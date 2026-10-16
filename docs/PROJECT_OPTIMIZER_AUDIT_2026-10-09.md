# 项目优化审计与验证（2026-10-09）

模式：project-optimizer safe。先审计后分批优化，已完成源码、性能、安全、数据库与 Docker 检查，并应用及验证低风险修复。使用技能：`C:/Users/13023/.codex/skills/project-optimizer/SKILL.md`。

后续历史拖动修复：本报告下述1444根4H起点是当时的近期缓存边界。用户反馈后已取消该限制、修复快速跨边界位移、开发服务旧代码缓存及tooltip错位；真实鼠标验证BTC日线可到2017年的行情源起点。B05的临时故障误判终点也已处理。详见 `HISTORY_DRAG_FIX_2026-10-09.md`，当前测试为后端76项、前端25项。

## 1. 项目概况

- Vue 3 / Pinia / Vue Router / ECharts；Spring Boot 3.5.16、Java 21、JPA/JdbcTemplate；MySQL 8.4 + ClickHouse 25.8.33.6。
- Compose 四容器本地开发拓扑。用户明确要求前端与 API 保留局域网访问；MySQL 可收紧为本机访问。
- 根目录无 Git 仓库，使用基线逐文件比对。优化前保存 74 个源码/配置/文档文件和 SHA-256 清单于 `output/project-optimizer/2026-10-09/baseline/`；另将遗漏的 `backend/Dockerfile.runtime` 按修改前已读取原文补入并标明来源，共75个文件。未复制 `.env`、凭据或数据库数据。
- 初始测试仅历史范围服务14项；现为后端64项、前端20项。暂无 lint/typecheck 脚本或并发/吞吐基准。模拟交易、新闻和登录是占位页面，未发现下单或资金转移代码。

## 2. 问题清单（证据、优先级、影响）

以下行号对应优化前基线。P1 优先修复正确性/安全，P2 为功能可靠性与性能风险，P3 为交付和维护。没有确认 P0。代码复杂度与潜在瓶颈不等于已经测得的性能收益。

| 编号 | 优先级/确认程度 | 位置与证据 | 预期影响 | 风险/工作量 | 建议与本次范围 |
|---|---|---|---|---|---|
| F01 | P1 已复现 | `stores/market.js:50,64`；新 WS 行情被旧 REST/WS 覆盖 | 价格与行情时间倒退 | 低/小 | 按时间戳单调提交；本次修复 |
| F02 | P2 已复现 | `stores/market.js:44,59`；并发同参数调用两次，首个结束就清 loading | 重复网络请求、加载状态失真 | 低/小 | 在途合并及请求计数；本次修复 |
| F03 | P2 已确认 | `useTickerPolling.js:85-101`；握手停在 CONNECTING 时无 REST 兜底 | 握手异常后报价不刷新 | 低/小 | 连接阶段兜底及超时；本次修复 |
| F04 | P2 已确认 | `useCandleArchive.js:53`；REST 历史响应未提交到 streamCandles | OHLC/成交量降级更新丢失 | 低至中/小 | 复用正式 K 线校验并忽略过期响应；本次修复 |
| F05 | P2 已确认重复工作，负载收益未测 | `useTickerPolling.js:7,66`、`CryptoMarketDataService.java:75-91`；降级每200ms获取整类 ticker | 上游调用及持久化重复 | 中/中 | UI刷新率保持，后续测量并设计后端请求合并/退避 |
| F06 | P2 已复现 | `MarketChart.vue:109`；150000项展开到 Math.min 抛 RangeError | 大量历史数据时图表失效 | 低/很小 | 单次循环求极值；本次修复，保留拖动逻辑 |
| F07 | P2 已确认 | `useCandleArchive.js:7`；正式推送限四种周期，历史视图含5m/1D | 部分历史视图仅有 ticker 预览 | 中/中 | 后续扩展对应周期的正式更新路径 |
| F08 | P2 已复现 | `streamArchive.js:25,51`；前端可入队后端拒绝的负成交量，400统一重试 | 坏记录阻塞正常归档 | 中/中 | 校验对齐与隔离永久失败记录，后续专项修复 |
| F09 | P2 已确认 | `stores/market.js:112`、后端`:68`；自选不限数、ticker API每批上限32 | 大自选列表降级刷新400 | 低至中/小 | 分批请求；本次修复 |
| F10 | P3 已确认 | `router/index.js:2`；所有路由静态导入 | 非图表页面也加载图表模块 | 低/小 | 路由懒加载；本次修复 |
| B01 | P1 已确认 | `CryptoMarketController.java:69-76`、无认证配置 | LAN客户端可启动导入或提交行情 | 中/中 | 保留用户要求的LAN访问；认证、写入来源和限流留待独立设计 |
| B02 | P1 已确认 | `OkxPublicClient.java:27-32`、`addCandles:359-364`、导入`:102-104`；缺失data/坏行变为空页 | 导入可能误报完成 | 低/小 | 明确502，真正空数组才是空页；本次修复，不执行导入 |
| B03 | P2 已确认 | REST与stream OHLC校验不同，DTO与varchar长度不同，原始长数值字符串可入库 | 数据异常或输入触发500 | 低至中/中 | 本次优先补解析/空请求和安全输入边界；不改数据库字段 |
| B04 | P2 已确认 | funding/turnover ConcurrentHashMap 仅TTL命中，无key淘汰 | 长期多品种访问增长内存 | 低至中/中 | 后续加入容量上限与淘汰测试 |
| B05 | P2 已确认 | 历史`:258-260,277-279`；上游失败且本地无旧记录时hasMore=false | 临时故障与真实终点混淆 | 中/中 | 后续协调前后端故障/游标合同，不在本次静默改变 |
| B06 | P3 已确认 | 导入`:136-156`；原始错误文本公开、所有运行时错误重试 | 内部信息暴露、无效重试 | 低至中/中 | 后续稳定错误码并分类重试 |
| B07 | P3 单节点可接受，扩展假设 | 导入仅进程内互斥、统计未限定当前范围 | 多实例游标竞争或统计偏差 | 中/中 | 扩容前租约/并发测试；不改暂停与导入范围 |
| D01 | P1 已确认 | Compose及实际MySQL绑定0.0.0.0/[::]:3307；开发默认密码可被使用 | 数据库对LAN暴露；未读取实际密码强度 | 低至中/小 | 默认仅本机发布，保留已有凭据；本次修复 |
| D02 | P2 已确认 | backend/runtime Dockerfile及容器 Config.User空 | Java进程权限过大 | 低/小 | 固定无权限用户；本次修复。前端宿主挂载权限另验 |
| D03 | P2 已确认 | json-file日志无配置 | 长期日志无容量限制 | 低/小 | 10MB×3文件轮转；本次修复 |
| D04 | P2 已确认 | API/frontend无healthcheck，restart=no | 缺少故障探测/恢复策略 | 低至中/中 | 本次增加可用的前端探测；后端探测/重启策略保留独立评估 |
| D05 | P2 已确认结构，性能假设 | `TieredCandleStore.java:80-93`；持有热层锁时同步冷层HTTP，超时30s | 冷层抖动可能占用连接/拉长锁等待 | 中至高/中 | 补安全测试后再测锁等待；不改版本与事务算法 |
| D06 | P2 规模假设 | 超龄入队扫描、旧空分区不断保留；小样本EXPLAIN估计1行 | 长期分区/扫描成本 | 高/中 | 写入屏障及批准后处理；不自动删分区或加索引 |
| D07 | P2 已确认测试缺口 | 现有仅历史范围服务测试 | 归档核对失败/删行/新版本保护缺少回归 | 低/中 | 本次增加mock安全边界测试，不写数据库 |
| D08 | P3 已确认 | backend Dockerfile先COPY src后下载依赖；context含output与浏览器产物 | 重复下载与无关构建输入 | 低/小 | BuildKit缓存并忽略产物；本次修复 |

### 数据库只读检查

- MySQL热层主键、旧历史复合索引、费率索引均存在。游标查询使用 PRIMARY/range/Backward index scan；费率查询使用 idx_funding_pair_observed/ref/Backward index scan/Using index。
- outbox有queued_at索引且当前为空；filesort/ALL的空表计划不能证明缺索引。超龄扫描为分区裁剪后ALL，小样本不能证明瓶颈。
- ClickHouse为ReplacingMergeTree(version)，业务读取FINAL去重。代表性EXPLAIN主键过滤从72 parts/112 granules裁到10 parts/46 granules，排序键在生效。
- 归档已有outbox、字段与版本回读核对、同版本删行保护。本次不改DDL、索引、分区、迁移、训练口径或冷热存储算法。

### 安全检查边界

- `.env`不展示、不复制；SQL使用参数化或可信数值生成，tooltip做HTML转义；仅health/info暴露为Actuator端点。
- 当前npm audit结果为0条已知公告，不等于证明不存在漏洞。Java全依赖CVE扫描和容器镜像CVE扫描本次未运行，不能宣称后端/镜像零漏洞。
- 无认证的LAN写接口是仍需处理的实际风险。现有JPA ddl-auto:update与启动受管建表属于生产部署前需要治理的事项，本次保留既有配置。

## 3. 已完成优化

| 文件 | 修改及目的 |
|---|---|
| `frontend/src/stores/market.js` | 新旧行情按数据时间戳提交；规范化同集合在途请求复用；按逻辑在途数管理loading；32品种分批且等待全批完成；REST正式K线复用OHLC校验与版本保护进入store |
| `frontend/src/composables/useTickerPolling.js` | WS连接期间保留REST兜底，10秒握手超时；接受有效报价后才停兜底；切品种、关闭与卸载清理定时器和待提交报价，保持200ms行情刷新节奏 |
| `frontend/src/composables/useCandleArchive.js` | REST响应同步到图表store；局部AbortController、代次和生命周期检查阻止旧请求覆盖或解锁新请求 |
| `frontend/src/router/index.js` | View改为动态导入，非图表路由按需加载 |
| `frontend/src/components/MarketChart.vue`、`src/utils/chartPriceWindow.js` | 可见区极值改为一次循环；保持价格轴公式和缩放/历史手势，避免大数组展开参数导致RangeError |
| `backend/.../crypto/OkxPublicClient.java` | 缺失、null、非数组data明确返回502，真正空数组合法 |
| `backend/.../crypto/CryptoMarketDataService.java` | 整页校验9字段K线的时间、OHLC、量额、确认状态，验证成功后才发布；输入元信息长度及数值规范化，修复精度减scale的整数溢出绕过 |
| `compose.yaml` | MySQL宿主3307仅127.0.0.1；前端5173/API8080保留LAN；四服务json-file日志10m×3轮转；新增前端Node HTTP健康检查 |
| `backend/Dockerfile`、`backend/Dockerfile.runtime` | Java运行用户UID/GID10001及JAR权限；标准构建增加Maven BuildKit缓存 |
| `frontend/Dockerfile`、`.dockerignore`、`.gitignore` | npm下载缓存；根构建上下文/未来版本控制排除output和浏览器产物 |
| 两个前端测试文件、四个新增后端测试类 | 覆盖行情竞态/分批/降级/取消/路由、大数组，以及上游校验和归档失败/版本保护；不改存储算法 |

修改14个已有文件、新增7个实现/测试文件与本报告；精确清单在 `output/project-optimizer/2026-10-09/changes.json`，源文件差异在 `source-changes.diff`。逐文件哈希比对确认 package-lock、pom、SQL、存储生产代码及其余既有文件未变。没有引入依赖或升级版本。

## 4. 验证结果

| 命令/检查 | 结果与范围 |
|---|---|
| `mvn -B -ntp -f backend/pom.xml test` | 64/64通过，0失败/错误/跳过，Maven15.415秒；包含原14历史、37上游/输入、13归档/分层读取用例 |
| 前端宿主 `npm test`、`docker compose exec -T frontend npm test` | 均20/20通过；真实Vue/Pinia及源代码，HTTP、WebSocket、计时器/生命周期边界采用替身 |
| 前端宿主 `npm run build`、容器 `npm run build` | 均通过，Vite报告分别5.70/5.50秒 |
| `docker compose config --quiet`、`docker compose build backend frontend` | 均通过，后端JAR打包成功；构建阶段跳过测试，测试由上列独立套件完成 |
| `docker compose up -d --no-build` | 优化已应用；四容器running，MySQL/ClickHouse/frontend健康；后端health端点UP，`id`为10001(app) |
| 持久卷/端口/日志核对 | 四个命名卷及挂载路径一致；MySQL127.0.0.1:3307，CH127.0.0.1:8123，前端/API保持原发布端口；四服务日志轮转生效 |
| LAN访问 | 从宿主一个有网关接口IP访问前端200/API UP；另外两个接口不可达。未从另一台物理设备验证，不保证其防火墙/路由配置 |
| `npm audit --json` | 审计阶段运行容器依赖0条已知公告；锁文件未变，镜像npm ci亦报告0条公告 |
| 浏览器五种历史范围、恢复视图、加载更早后恢复、键盘及375px布局 | 全部通过；保留UTC+8日历边界和完整选中范围；截图在 `output/playwright/history-range-desktop.png` / `history-range-mobile.png` |
| 浏览器真实鼠标历史拖动 | 通过；极限缩放span=2保持不变，300→600→1200→1444根，到当前可获取4H边界2026-02-10T16:00:00Z，hasMore=false；到边界继续拖动正常停止，恢复100根视图 |
| 浏览器路由 | 总览、行情、自选、BTC现货/永续详情、模拟交易、新闻、个人中心8条路由200且无pageerror；两详情实际K线非空 |
| 暂停导入与存储状态 | PAUSED、3699页/369900根、0/48周期；重建前后统计一致，未恢复批量导入；存储模式mysql-clickhouse，pending=false、hotDays=2 |
| 未配置/未运行 | lint/typecheck未配置；Java完整依赖及镜像CVE扫描、真实DB并发删除竞态、压测、长时间断网/灾备恢复、runtime Dockerfile独立打包未运行 |

最初默认沙箱Maven长时间未完成并出现拒绝访问，Docker命名管道/Windows Vite realpath也出现权限失败，临时本机预览不可连；取消首次Maven后切换经批准工具权限，上述最终检查通过。浏览器脚本曾因详情页标题定位与残留菜单状态失败，修正测试定位并从干净页面重跑通过，无需改产品代码。归档安全测试检查Mock交互、SQL谓词与版本参数，不能替代真实数据库并发证明。

机器可读证据：`backend-verification.json`、`frontend-verification.json`、`history-range-results.json`、`history-pan-results.json`、`route-smoke-results.json`、`after-containers.json`、`after-import.json`、`lan-access.json`，均在 `output/project-optimizer/2026-10-09/`。测试浏览器及临时预览服务已关闭。

## 5. 性能对比

| 相同负载/指标 | 优化前 | 优化后 | 可支持的结论 |
|---|---|---|---|
| 同规范化集合两次并发ticker请求 | 2次HTTP调用 | 1次 | 此负载重复请求减少50%，不代表所有页面请求减半 |
| `/profile`生产静态页面实际JS响应体 | 749745字节/3文件 | 348954字节/3文件 | 此非图表路由少加载400791字节，减少53.46%；图表模块不再提前下载。未测首屏时间/帧率 |
| 全产物JS总量/gzip | 749745 / 261461字节 | 755992 / 269698字节 | 分块与修复使总量略增，不能称总包缩小；CSS34923/gzip7167字节保持一致 |
| 50000根可见数据价格轴函数CPU均值 | 1.4149ms | 0.1016ms | 本机Node微基准，5次预热、7组×20次；仅支持该函数，不代表ECharts全渲染改善 |
| 150000根可见数据同一极值函数 | RangeError | 返回有限值 | 已消除大数组调用参数上限导致的失败 |
| BTC/4H/300根数据库历史接口均值 | 45.39ms | 53.41ms | 当前7次串行样本后值更高，尚不能区分运行波动与变化，不宣称数据库加速；未改SQL/索引 |

数据库接口均2次预热、7次串行。前样本ms：43.36/55.54/43.29/40.87/46.61/43.84/44.20；后样本：58.32/62.56/50.88/48.22/56.17/48.04/49.67。后端刚重启，负载/JIT等未控制；这不是统计显著的吞吐结论。证据在 `baseline-api.json` / `after-api.json`。

静态路由测试使用优化前dist副本和优化后dist、同一本机Node服务器和浏览器、禁缓存读取相同/profile；资源响应体不是压缩线传字节。CPU函数基准从基线源码提取原函数并使用相同确定性数据。证据在 `bundle-browser-results.json`、`baseline-bundle.json` / `after-bundle.json`、`chart-extrema-benchmark.json`。

根Docker context原有浏览器与output产物156文件、2534512字节（备份前测量），现已排除。构建日志确认后端只传57.40kB、前端163.29kB；不将增量传输与完整上下文计数比较，也不将不同冷/热缓存构建时间称为提速。

## 6. 风险与回滚方式

已验证覆盖范围内未发现功能回归，但不能承诺所有长期运行/网络故障行为均无变化。仍有P1 LAN无认证写接口；本次保持既有访客功能和用户指定LAN访问，未把认证设计混入低风险修复。数据库接口单次样本均值上升也在上表保留，后续需要受控测量。

没有Git仓库，回滚材料为75文件基线、哈希清单、14文件diff及新文件清单。若需回滚，仅从基线恢复changes.json中modified文件，并按added清单处理本次新增实现/测试，避免覆盖之后的用户修改；重建前先复核哈希。恢复Compose会重新开放MySQL到LAN，应明确评估是否保留收紧设置。

旧运行镜像已保留为 `real-time-quotes-backend:pre-optimizer-20261009`、`real-time-quotes-frontend:pre-optimizer-20261009`，原镜像ID和卷映射在 `baseline-containers.json`。恢复镜像时同时恢复相应源文件（前端为宿主源码挂载），再使用Compose更新容器。全部数据库卷、凭据和暂停断点保留；不需要数据恢复，不执行down -v或恢复批量导入。

## 7. 下一步建议

优先设计LAN写入身份、权限和限流，保持公共只读行情的访问方式；随后处理归档永久错误隔离、5m/日线正式更新、临时失败与历史终点的区分、后端缓存容量与降级请求合并。建立相同预热/负载的接口测量、长历史ECharts帧耗时、真实DB并发/锁等待和故障恢复基准后，再决定索引、分区和冷热事务改造。生产部署需受控迁移、正式前端服务、后端健康探测/恢复策略、完整依赖/镜像扫描及备份恢复验证。
